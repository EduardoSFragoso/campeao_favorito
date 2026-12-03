package br.com.favorito.api.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import br.com.favorito.api.auth.UserRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Servidor REAL (Tomcat em porta aleatória) para o contrato de forwarded headers usado pelo rate
 * limit — substitui os antigos LoginRateLimiterForwardedTest, RegisterRateLimitTest e
 * ForwardedHeaderRemoteAddrTest, que simulavam o proxy com {@code new ForwardedHeaderFilter()}
 * (filtro marcado para remoção no Spring Boot e que a strategy FRAMEWORK registrava).
 *
 * <p>Com {@code server.forward-headers-strategy: native} (RemoteIpValve), válido em application.yml
 * para todos os perfis: o cliente dos testes conecta do loopback — o ÚNICO proxy de confiança —,
 * então (a) X-Forwarded-For do proxy define o bucket do rate limit e (b) o header Forwarded (RFC
 * 7239) NÃO é obedecido. Exige Postgres real (DB_URL), como o smoke test: roda na CI e localmente
 * com DB_URL no ambiente.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "app.jwt.secret=" + SegredoDeTeste.JWT_SECRET)
@EnabledIfEnvironmentVariable(named = "DB_URL", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ForwardHeadersNativoIntegracaoTest {

  private static final String LOGIN =
      "{\"email\":\"nao-existe@exemplo.dev\",\"password\":\"12345678\"}";

  @LocalServerPort int porta;

  @Autowired UserRepository users;

  private final HttpClient cliente = HttpClient.newHttpClient();

  private int post(String caminho, String corpo, String header, String valor) throws Exception {
    var pedido =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + porta + caminho))
            .header("Content-Type", "application/json");
    if (valor != null) {
      pedido = pedido.header(header, valor);
    }
    return cliente
        .send(
            pedido.POST(HttpRequest.BodyPublishers.ofString(corpo)).build(),
            HttpResponse.BodyHandlers.ofString())
        .statusCode();
  }

  private int loginCom(String header, String valor) throws Exception {
    return post("/api/auth/login", LOGIN, header, valor);
  }

  /** (a) Caracterização sem regressão: o XFF do proxy (loopback) define o bucket. */
  @Test
  void xForwardedForDoProxyDefineOBucketDoRateLimit() throws Exception {
    var ip = "203.0.113.23";
    for (int i = 0; i < 10; i++) {
      assertEquals(401, loginCom("X-Forwarded-For", ip), "tentativa " + i);
    }
    assertEquals(429, loginCom("X-Forwarded-For", ip), "11ª do mesmo IP → 429");
    assertEquals(401, loginCom("X-Forwarded-For", "203.0.113.99"), "outro IP não herda o bloqueio");
  }

  /**
   * Cadeia multi-hop: com o RemoteIpValve vale o PRIMEIRO NÃO-CONFIÁVEL da direita (10.0.0.2),
   * diferente do filtro antigo (primeiro da esquerda). Cadeia assim NÃO ocorre em produção — o
   * nginx único SOBRESCREVE X-Forwarded-For com $remote_addr — e o teste fixa o comportamento do
   * valve. Falha no código antigo (framework), que usava 203.0.113.7 como bucket.
   */
  @Test
  void cadeiaDeProxiesFicaComOPrimeiroNaoConfiavelDaDireita() throws Exception {
    var cadeia = "203.0.113.7, 10.0.0.1, 10.0.0.2";
    for (int i = 0; i < 10; i++) {
      loginCom("X-Forwarded-For", cadeia);
    }
    assertEquals(429, loginCom("X-Forwarded-For", cadeia));
    assertEquals(
        401,
        loginCom("X-Forwarded-For", "203.0.113.7"),
        "o bucket NÃO pode ser o primeiro IP da esquerda (comportamento do filtro antigo)");
  }

  /**
   * (b) Garantia de segurança fixada em servidor real: um Forwarded: for=IP forjado NÃO renova o
   * bucket do rate limit — todas as chamadas caem no bucket do cliente real (loopback) e a 11ª toma
   * 429. NOTA: no código antigo (strategy framework do Boot 4) este teste TAMBÉM passava, porque o
   * Boot 4 usa {@code server.request.header.forwarded.naming: X_FORWARDED} por padrão — o Forwarded
   * RFC 7239 só era obedecido pelo {@code ForwardedHeaderFilter} do spring-web que os testes
   * antigos registravam À MÃO no MockMvc (e que está marcado para remoção). O teste existe para o
   * contrato não regredir (ex.: alguém ligar {@code naming: RFC_7239}).
   */
  @Test
  void headerForwardedRfc7239NaoEhObedecido() throws Exception {
    int ultima = 0;
    for (int i = 0; i < 11; i++) {
      ultima = loginCom("Forwarded", "for=203.0.113." + (100 + i));
    }
    assertEquals(429, ultima, "Forwarded forjado NÃO pode renovar o bucket a cada chamada");
  }

  @Test
  void semHeaderDeProxyOBucketEhOClienteReal() throws Exception {
    int ultima = 0;
    for (int i = 0; i < 11; i++) {
      ultima = loginCom(null, null);
    }
    assertEquals(429, ultima, "sem header, todas as chamadas compartilham o bucket do cliente");
  }

  /** Cobertura migrada do RegisterRateLimitTest: 5 registros/min por IP, o 6º toma 429. */
  @Test
  void registerRespeitaOLimitePorIpDoXForwardedFor() throws Exception {
    try {
      for (int i = 0; i < 5; i++) {
        int status =
            post(
                "/api/auth/register",
                "{\"email\":\"ffwd-r55-"
                    + i
                    + "@exemplo.dev\",\"password\":\"12345678\",\"displayName\":\"Ana\"}",
                "X-Forwarded-For",
                "203.0.113.55");
        assertEquals(201, status, "registro " + i);
      }
      int sexta =
          post(
              "/api/auth/register",
              "{\"email\":\"ffwd-r55-6@exemplo.dev\",\"password\":\"12345678\",\"displayName\":\"Ana\"}",
              "X-Forwarded-For",
              "203.0.113.55");
      assertEquals(429, sexta);

      int outroIp =
          post(
              "/api/auth/register",
              "{\"email\":\"ffwd-r66-0@exemplo.dev\",\"password\":\"12345678\",\"displayName\":\"Ana\"}",
              "X-Forwarded-For",
              "203.0.113.66");
      assertEquals(201, outroIp, "outro IP não herda o bloqueio");
    } finally {
      limparUsuarios("ffwd-r55-", "ffwd-r66-");
    }
  }

  private void limparUsuarios(String... prefixos) {
    users.deleteAll(
        users.findAll().stream()
            .filter(u -> Arrays.stream(prefixos).anyMatch(u.getEmail()::startsWith))
            .toList());
  }

  @AfterAll
  void limpezaFinal() {
    limparUsuarios("ffwd-");
  }
}
