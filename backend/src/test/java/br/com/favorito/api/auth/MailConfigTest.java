package br.com.favorito.api.auth;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * Seleção do transporte de e-mail: SEM app.smtp.host configurado, o envio é de LOG (dev/CI não têm
 * segredo); COM host, o envio é SMTP real. Falha no código antigo, que só tinha o transporte de log
 * em qualquer configuração.
 */
class MailConfigTest {

  @Configuration
  @EnableConfigurationProperties(br.com.favorito.api.config.SmtpProperties.class)
  @Import(MailConfig.class)
  static class Config {}

  private final ApplicationContextRunner comHost =
      new ApplicationContextRunner()
          .withUserConfiguration(Config.class)
          .withBean(JavaMailSender.class, () -> mock(JavaMailSender.class))
          .withPropertyValues(
              "app.smtp.host=smtp.exemplo.dev",
              "app.smtp.port=587",
              "app.smtp.user=app@exemplo.dev",
              "app.smtp.password=senha-app",
              "app.smtp.from=campeoes@exemplo.dev");

  /** Reproduz o cenário real de dev/CI: sem spring.mail.host, o autoconfig NÃO cria o bean. */
  private final ApplicationContextRunner semHost =
      new ApplicationContextRunner().withUserConfiguration(Config.class);

  /** Perfil prod SEM SMTP_HOST: o link de verificação (token cru) iria SÓ para o log. */
  private final ApplicationContextRunner prodSemHost =
      new ApplicationContextRunner()
          .withUserConfiguration(Config.class)
          .withPropertyValues("spring.profiles.active=prod");

  /** Perfis dev/test sem host: o transporte de log continua valendo. */
  private final ApplicationContextRunner devSemHost =
      new ApplicationContextRunner()
          .withUserConfiguration(Config.class)
          .withPropertyValues("spring.profiles.active=dev");

  /**
   * Host configurado mas sem bean JavaMailSender é configuração quebrada; o contexto deve falhar
   * ruidoso, não cair silenciosamente no transporte de log em produção.
   */
  private final ApplicationContextRunner hostSemSender =
      new ApplicationContextRunner()
          .withUserConfiguration(Config.class)
          .withPropertyValues(
              "app.smtp.host=smtp.exemplo.dev",
              "app.smtp.user=app@exemplo.dev",
              "app.smtp.password=senha-app",
              "app.smtp.from=campeoes@exemplo.dev");

  /** Prod com SMTP parcialmente configurado (falta user/senha): o boot deve falhar. */
  private final ApplicationContextRunner prodIncompleto =
      new ApplicationContextRunner()
          .withUserConfiguration(Config.class)
          .withBean(JavaMailSender.class, () -> mock(JavaMailSender.class))
          .withPropertyValues(
              "spring.profiles.active=prod",
              "app.smtp.host=smtp.exemplo.dev",
              "app.smtp.from=campeoes@exemplo.dev");

  @Test
  @DisplayName("host configurado sem JavaMailSender disponível: contexto falha ruidoso")
  void hostSemSenderFalhaRuidoso() {
    hostSemSender.run(ctx -> {
      org.junit.jupiter.api.Assertions.assertInstanceOf(
          BeanCreationException.class, ctx.getStartupFailure());
    });
  }

  @Test
  @DisplayName("SMTP configurado: enviar() entrega pelo JavaMailSender (from/to/assunto/texto)")
  void smtpConfiguradoEntrega() {
    comHost.run(ctx -> {
      EmailEnviador enviador = ctx.getBean(EmailEnviador.class);
      assertInstanceOf(SmtpEmailEnvio.class, enviador, "host presente → transporte SMTP");

      enviador.enviar("ana@exemplo.dev", "Confirme", "corpo");
      var msgs = org.mockito.ArgumentCaptor.forClass(SimpleMailMessage.class);
      verify(ctx.getBean(JavaMailSender.class), times(1)).send(msgs.capture());
      var msg = msgs.getValue();
      org.junit.jupiter.api.Assertions.assertEquals("ana@exemplo.dev", msg.getTo()[0]);
      org.junit.jupiter.api.Assertions.assertEquals("Confirme", msg.getSubject());
      org.junit.jupiter.api.Assertions.assertEquals("corpo", msg.getText());
      if (msg.getFrom() != null) {
        org.junit.jupiter.api.Assertions.assertEquals("campeoes@exemplo.dev", msg.getFrom());
      }
    });
  }

  @Test
  @DisplayName(
      "sem app.smtp.host: transporte continua o de LOG e o JavaMailSender nem existe em uso")
  void semHostContinuaLog() {
    semHost.run(ctx -> {
      EmailEnviador enviador = ctx.getBean(EmailEnviador.class);
      assertInstanceOf(LogEmailEnviador.class, enviador, "sem host → transporte de log");
      // e não há bean de JavaMailSender registrado (o autoconfig não o cria sem host)
      org.junit.jupiter.api.Assertions.assertFalse(ctx.containsBean("mailSender"));
    });
  }

  /**
   * Prod SEM SMTP não pode cair no transporte de log: o link de verificação (com o token cru) é
   * escrito no log e o cadastro fica inalcançável por e-mail. Falha no código antigo, que escolhia
   * log silenciosamente em qualquer perfil.
   */
  @Test
  @DisplayName("perfil prod sem SMTP_HOST: boot FALHA listando as variáveis, sem valores")
  void prodSemSmtpNaoSobe() {
    prodSemHost.run(ctx -> {
      Throwable falha = ctx.getStartupFailure();
      assertInstanceOf(BeanCreationException.class, falha, "prod sem SMTP: não sobe");
      String msg = falha.getMessage();
      for (String variavel :
          new String[] {"SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_FROM"}) {
        org.junit.jupiter.api.Assertions.assertTrue(
            msg.contains(variavel), "mensagem de boot deve citar a variável " + variavel);
      }
    });
  }

  @Test
  @DisplayName("perfil dev/test SEM host: contexto sobe com o transporte de log")
  void perfisDevTestContinuamComLog() {
    devSemHost.run(ctx -> {
      org.junit.jupiter.api.Assertions.assertNull(
          ctx.getStartupFailure(), "dev sem host deve subir normalmente");
      assertInstanceOf(LogEmailEnviador.class, ctx.getBean(EmailEnviador.class));
    });
  }

  /**
   * SMTP parcialmente configurado em prod (aqui: falta SMTP_USER/smtp.password) é uma bomba: o
   * JavaMailSender E existe, então o contexto antigo SUBIA e a falha só aparecia no primeiro envio.
   * Novo contrato: o produto do guard de prod com host, user, senha e from — boot falha listando os
   * NOMES, sem valores. Falha no código antigo (contexto subia).
   */
  @Test
  @DisplayName(
      "perfil prod sem SMTP_USER/SMTP_PASSWORD: boot FALHA listando os nomes das variáveis")
  void prodSemCredenciaisNaoSobe() {
    prodIncompleto.run(ctx -> {
      Throwable falha = ctx.getStartupFailure();
      assertInstanceOf(BeanCreationException.class, falha, "prod incompleto: não sobe");
      String msg = falha.getMessage();
      for (String variavel :
          new String[] {"SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_FROM"}) {
        org.junit.jupiter.api.Assertions.assertTrue(
            msg.contains(variavel), "mensagem de boot deve citar a variável " + variavel);
      }
    });
  }

  /**
   * O application.yml REAL, com as 5 variáveis SMTP da VM, tem de montar o SMTP inteiro: o
   * autoconfig cria o JavaMailSender (exige {@code spring.mail.host} — NÃO {@code app.mail.*}) e o
   * MailConfig escolhe o transporte SMTP. Falha no código antigo, em que o bloco {@code mail:}
   * estava indentado dentro de {@code app:} (virava {@code app.mail.*}, invisível ao autoconfig, e
   * o JavaMailSender nem existia — em prod completo o boot morria).
   */
  @Test
  @DisplayName("application.yml real + 5 variáveis SMTP: JavaMailSender criado com host/required")
  void applicationYmlRealMontaOJavaMailSender() {
    new ApplicationContextRunner()
        .withInitializer(
            new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())
        .withUserConfiguration(Config.class)
        .withConfiguration(
            org.springframework.boot.autoconfigure.AutoConfigurations.of(
                org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration.class))
        .withPropertyValues(
            "SMTP_HOST=smtp.exemplo.dev",
            "SMTP_PORT=587",
            "SMTP_USER=app@exemplo.dev",
            "SMTP_PASSWORD=senha-app",
            "SMTP_FROM=campeoes@exemplo.dev")
        .run(ctx -> {
          var falha = ctx.getStartupFailure();
          if (falha != null) {
            throw new IllegalStateException("contexto não subiu", falha);
          }
          var sender =
              (org.springframework.mail.javamail.JavaMailSenderImpl)
                  ctx.getBean(JavaMailSender.class);
          org.junit.jupiter.api.Assertions.assertEquals(
              "smtp.exemplo.dev", sender.getHost(), "spring.mail.host lido do yml");
          org.junit.jupiter.api.Assertions.assertEquals(
              "app@exemplo.dev", sender.getUsername(), "spring.mail.username lido do yml");
          org.junit.jupiter.api.Assertions.assertEquals(
              "true",
              sender.getJavaMailProperties().getProperty("mail.smtp.starttls.required"),
              "starttls.required lido do yml");
          assertInstanceOf(
              SmtpEmailEnvio.class,
              ctx.getBean(EmailEnviador.class),
              "SMTP completo → transporte SMTP real");
        });
  }
}
